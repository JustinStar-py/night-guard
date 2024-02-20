require('dotenv').config();
const axios = require('axios');

let options = {
  method: 'GET',
  url: 'https://chat-gpt-ai-bot.p.rapidapi.com/GenerateAIWritter',
  params: {
    prompt: 'write 2 lines of sentece in persian language, for good morning caption with emojis'
  },
  headers: {
    'X-RapidAPI-Key': process.env.API_KEY,
    'X-RapidAPI-Host': 'chat-gpt-ai-bot.p.rapidapi.com'
  }
};

const handleChatGPT = async (prompt) => {
    options.params.prompt = prompt;
    try {
        const response = await axios.request(options);
        return response.data;
    } catch (error) {
        console.error(error);
    }
}

module.exports = { handleChatGPT } 