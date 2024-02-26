require('dotenv').config();
const axios = require('axios');

let options = {
  method: 'POST',
  url: 'https://chatgpt-api8.p.rapidapi.com/',
  headers: {
    'content-type': 'application/json',
    'X-RapidAPI-Key': process.env.RAPID_API_KEY,
    'X-RapidAPI-Host': 'chatgpt-api8.p.rapidapi.com'
  },
  data: [
    {
      content: 'who won the super bowl 2019?',
      role: 'user'
    }
  ]
};

const handleChatGPT = async (prompt) => {
    options.data[0].content = prompt;
    try {
        const response = await axios.request(options);
        return response.data.text;
    } catch (error) {
        console.error(error);
    }
}

module.exports = { handleChatGPT } 